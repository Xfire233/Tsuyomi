/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.library

import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.ui.components.StateView
import org.tsuyomi.core.ui.components.InfoBanner
import org.tsuyomi.core.ui.components.TsuyomiSnackbarHost
import org.tsuyomi.core.ui.components.TsuyomiSnackbarResult
import org.tsuyomi.core.ui.components.TsuyomiStateKind
import org.tsuyomi.core.ui.components.TsuyomiTabOption
import org.tsuyomi.core.ui.components.TsuyomiTextTabRow
import org.tsuyomi.core.ui.components.TsuyomiTextTabPagerDefaults
import org.tsuyomi.core.ui.components.rememberTsuyomiSnackbarState
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.model.BookIdentity

@Composable
internal fun LibraryPresentation(
    state: LibraryUiState,
    primaryTabStates: Map<SystemLibraryFilter, LibraryUiState>,
    collections: List<LibraryCollection>,
    showNavigationNodes: Boolean,
    onSelectTab: suspend (SystemLibraryFilter) -> Unit,
    onOpenCollection: (LibraryCollection) -> Unit,
    onOpenBook: (LibraryEntry) -> Unit,
    onOpenMirror: (LibraryMirrorShortcut) -> Unit,
    onClearFilter: () -> Unit,
    onOpenUpdateSettings: () -> Unit,
    onCancelUpdateScan: () -> Unit,
    onRefreshUpdates: () -> Unit,
    onEditFilter: () -> Unit,
    onRetry: () -> Unit,
    onImportLocalBooks: (() -> Unit)?,
    coverState: @Composable (LibraryEntry) -> CoverUiState,
    onCoverVisibility: (LibraryEntry, Boolean) -> Unit,
    onLongPressBook: (BookIdentity) -> Unit,
    onToggleBookSelection: (BookIdentity) -> Unit,
    onLongPressCollection: (String) -> Unit,
    onToggleCollectionSelection: (String) -> Unit,
    onDropBooks: (LibraryDragPayload, LibraryDropDestination) -> Unit,
    onDropRejected: ((String) -> Unit)?,
    onDismissRefreshFailure: ((String) -> Unit)?,
    onIgnoreUpdate: suspend (org.tsuyomi.shared.librarydomain.UnresolvedUpdate) -> org.tsuyomi.shared.librarydomain.UpdateUndo?,
    onUndoUpdate: suspend (org.tsuyomi.shared.librarydomain.UpdateUndo) -> Unit,
    onViewportChanged: (LibraryViewport) -> Unit,
    onViewportSettled: suspend (Int, Int) -> Unit,
    reorderEnabled: Boolean,
    modifier: Modifier = Modifier,
    currentCollectionId: String? = null,
    onDisplayedTabSourceChanged: (State<SystemLibraryFilter>?) -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    val einkPageStateHolder = rememberSaveableStateHolder()
    val eink = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val snackbarHostState = rememberTsuyomiSnackbarState()
    val ignoreUpdateMessage = stringResource(R.string.updates_ignore_confirmed)
    val undoLabel = stringResource(R.string.updates_undo)
    val ignoreUpdate: (org.tsuyomi.shared.librarydomain.UnresolvedUpdate) -> Unit = { update ->
        scope.launch {
            val undo = onIgnoreUpdate(update) ?: return@launch
            if (snackbarHostState.showMessage(ignoreUpdateMessage, undoLabel) == TsuyomiSnackbarResult.ACTION_PERFORMED) {
                onUndoUpdate(undo)
            }
        }
    }
    if (!showNavigationNodes) {
        val dragCoordinator = remember(currentCollectionId) { LibraryDragCoordinator(reorderNodes = false) }
        Column(modifier.fillMaxSize()) {
            LibraryRefreshFailure(state.refreshFailure, onDismissRefreshFailure)
            Box(Modifier.weight(1f)) {
                einkPageStateHolder.SaveableStateProvider(
                    "library-child:${currentCollectionId ?: state.filter.name}:${state.updateFilter}:${state.sortMode}:${state.sortDescending}:${state.layout}:${if (eink) "EINK" else "STANDARD"}",
                ) {
                    LibraryPrimaryTabPage(
                        state = state,
                        collections = collections,
                        currentCollectionId = currentCollectionId,
                        isEink = eink,
                        onImportLocalBooks = onImportLocalBooks,
                        active = true,
                        dragCoordinator = dragCoordinator,
                        onOpenCollection = onOpenCollection,
                        onOpenBook = onOpenBook,
                        onOpenMirror = onOpenMirror,
                        onRetry = onRetry,
                        coverState = coverState,
                        onCoverVisibility = onCoverVisibility,
                        onLongPressBook = onLongPressBook,
                        onToggleBookSelection = onToggleBookSelection,
                        onLongPressCollection = onLongPressCollection,
                        onToggleCollectionSelection = onToggleCollectionSelection,
                        onDropBooks = onDropBooks,
                        onDropRejected = onDropRejected,
                        onIgnoreUpdate = ignoreUpdate,
                        onViewportChanged = onViewportChanged,
                        onViewportSettled = onViewportSettled,
                        reorderEnabled = reorderEnabled,
                    )
                }
                TsuyomiSnackbarHost(snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter))
            }
        }
        return
    }
    val primaryTabs = SystemLibraryFilter.primaryTabs
    val selectedTab = state.filter.takeIf { it in primaryTabs } ?: SystemLibraryFilter.ALL
    val pagerState = rememberPagerState(
        initialPage = libraryPrimaryPageFor(selectedTab),
        pageCount = primaryTabs::size,
    )
    val pageDragCoordinators = remember {
        primaryTabs.associateWith { LibraryDragCoordinator() }
    }
    val activeDragCoordinator = pageDragCoordinators.getValue(selectedTab)
    val instantMotion = LocalDisplayEnvironment.current.instantMotion || rememberSystemReducedMotion()
    var tabTransitionJob by remember { mutableStateOf<Job?>(null) }
    var tabSelectionJob by remember { mutableStateOf<Job?>(null) }
    var pendingTabTarget by remember { mutableStateOf<SystemLibraryFilter?>(null) }
    var pendingTabTransitionId by remember { mutableIntStateOf(0) }
    var pendingTabMotion by remember { mutableStateOf(instantMotion) }
    val currentOnSelectTab by rememberUpdatedState(onSelectTab)
    val currentSelectedTab by rememberUpdatedState(selectedTab)
    val currentDragActive by rememberUpdatedState(activeDragCoordinator.activePayload != null)
    val displayedTabState = remember(pagerState, eink) {
        derivedStateOf {
            if (eink) currentSelectedTab
            else pendingTabTarget ?: libraryPrimaryTabAt(pagerState.currentPage) ?: currentSelectedTab
        }
    }
    val displayedTab by displayedTabState
    val currentOnDisplayedTabSourceChanged by rememberUpdatedState(onDisplayedTabSourceChanged)
    DisposableEffect(displayedTabState) {
        currentOnDisplayedTabSourceChanged(displayedTabState)
        onDispose { currentOnDisplayedTabSourceChanged(null) }
    }
    suspend fun runTabScroll(target: Int, transitionId: Int) {
        try {
            org.tsuyomi.core.ui.components.TsuyomiTextTabPagerDefaults.animateScrollToTab(pagerState, target, instantMotion)
        } catch (e: CancellationException) {
            if (pendingTabTransitionId == transitionId) {
                tabSelectionJob?.cancel()
            }
            throw e
        } finally {
            if (pendingTabTransitionId == transitionId) {
                pendingTabTarget = null
            }
        }
    }
    val showDestinationRail = !eink && showNavigationNodes && state.isRootProjection &&
        activeDragCoordinator.activeBookIds.isNotEmpty()

    LaunchedEffect(selectedTab) {
        pageDragCoordinators
            .filterKeys { it != selectedTab }
            .values
            .forEach(LibraryDragCoordinator::cancel)
    }
    LaunchedEffect(selectedTab, instantMotion, eink) {
        if (eink) {
            tabTransitionJob?.cancel()
            pendingTabTarget = null
            return@LaunchedEffect
        }
        if (pendingTabTarget == selectedTab &&
            pendingTabMotion == instantMotion &&
            tabTransitionJob?.isActive == true
        ) {
            return@LaunchedEffect
        }
        val target = libraryPrimaryPageFor(selectedTab)
        if (pagerState.settledPage != target || pagerState.isScrollInProgress || pendingTabTarget != null) {
            val transitionId = ++pendingTabTransitionId
            pendingTabTarget = selectedTab
            pendingTabMotion = instantMotion
            tabSelectionJob?.cancel()
            tabTransitionJob?.cancel()
            tabTransitionJob = scope.launch { runTabScroll(target, transitionId) }
        }
    }
    LaunchedEffect(pagerState, eink) {
        if (eink) return@LaunchedEffect
        // Nested pre-fling can briefly report idle before the page is aligned.
        snapshotFlow {
            pagerState.settledPage.takeIf {
                !pagerState.isScrollInProgress &&
                    pagerState.currentPageOffsetFraction == 0f &&
                    pendingTabTarget == null
            }?.let { page -> page to currentSelectedTab }
        }
            .distinctUntilChanged()
            .filterNotNull()
            .collect { (page, selected) ->
                val tab = libraryPrimaryTabAt(page) ?: return@collect
                if (!currentDragActive && tab != selected) {
                    tabSelectionJob?.cancel()
                    tabSelectionJob = scope.launch { currentOnSelectTab(tab) }
                }
            }
    }

    Box(modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            if (showNavigationNodes) {
                TsuyomiTextTabRow(
                    options = primaryTabs.map { tab ->
                        TsuyomiTabOption(
                            key = tab.name,
                            label = when (tab) {
                                SystemLibraryFilter.ALL -> "书架"
                                SystemLibraryFilter.CONTINUE -> "继续阅读"
                                SystemLibraryFilter.READ_LATER -> "稍后再读"
                                SystemLibraryFilter.UNREAD, SystemLibraryFilter.DORMANT -> error("Not a primary tab")
                            },
                        )
                    },
                    selectedKey = displayedTab.name,
                    onSelect = { key ->
                        val target = primaryTabs.indexOfFirst { it.name == key }
                        if (target >= 0 && !currentDragActive) {
                            val targetTab = primaryTabs[target]
                            if (eink) {
                                if (targetTab != selectedTab) {
                                    tabSelectionJob?.cancel()
                                    tabSelectionJob = scope.launch { currentOnSelectTab(targetTab) }
                                }
                            } else if (target != pagerState.settledPage ||
                                pagerState.isScrollInProgress ||
                                targetTab != currentSelectedTab
                            ) {
                                val transitionId = ++pendingTabTransitionId
                                pendingTabTarget = targetTab
                                pendingTabMotion = instantMotion
                                tabSelectionJob?.cancel()
                                if (targetTab != currentSelectedTab) {
                                    tabSelectionJob = scope.launch { currentOnSelectTab(targetTab) }
                                }
                                tabTransitionJob?.cancel()
                                tabTransitionJob = scope.launch { runTabScroll(target, transitionId) }
                            }
                        }
                    },
                    modifier = Modifier.testTag("library-primary-tabs"),
                    pagerState = if (eink) null else pagerState,
                    lockedTargetIndex = pendingTabTarget?.let { primaryTabs.indexOf(it).takeIf { i -> i >= 0 } },
                )
            }
            LibraryRefreshFailure(state.refreshFailure, onDismissRefreshFailure)
            if (showNavigationNodes && state.isRootProjection && state.updateFilter == LibraryUpdateFilter.UPDATES_ONLY) {
                LibraryFilterSummary(
                    count = state.projectedEntries().size,
                    onEdit = onEditFilter,
                    onClear = onClearFilter,
                )
            }
            if (showDestinationRail) {
                LibraryDragDestinationRail(
                    collections = collections.filter { it.parentCollectionId == null },
                    mirrors = state.mirrorShortcuts.filter { it.targetId == null },
                    coordinator = activeDragCoordinator,
                )
            }
            if (showNavigationNodes && state.isRootProjection) {
                LibraryUpdateHeader(
                    state = state,
                    onCancelScan = onCancelUpdateScan,
                    onRetryScan = onRefreshUpdates,
                    onOpenSettings = onOpenUpdateSettings,
                )
            }
            val pagerContent: @Composable () -> Unit = {
                HorizontalPager(
                    state = pagerState,
                    key = { page -> primaryTabs[page].name },
                    flingBehavior = TsuyomiTextTabPagerDefaults.flingBehavior(pagerState),
                    userScrollEnabled = libraryPagerUserScrollEnabled(activeDragCoordinator.activePayload != null),
                    modifier = Modifier.fillMaxSize().testTag("library-primary-pager"),
                ) { page ->
                    val tab = primaryTabs[page]
                    val pageState = requireNotNull(primaryTabStates[tab]) {
                        "Library primary page state missing for $tab"
                    }
                    LibraryPrimaryTabPage(
                        state = pageState,
                        collections = collections,
                        isEink = false,
                        onImportLocalBooks = onImportLocalBooks,
                        active = page == pagerState.settledPage && tab == selectedTab,
                        dragCoordinator = pageDragCoordinators.getValue(tab),
                        onOpenCollection = onOpenCollection,
                        onOpenBook = onOpenBook,
                        onOpenMirror = onOpenMirror,
                        onRetry = onRetry,
                        coverState = coverState,
                        onCoverVisibility = onCoverVisibility,
                        onLongPressBook = onLongPressBook,
                        onToggleBookSelection = onToggleBookSelection,
                        onLongPressCollection = onLongPressCollection,
                        onToggleCollectionSelection = onToggleCollectionSelection,
                        onDropBooks = onDropBooks,
                        onDropRejected = onDropRejected,
                        onIgnoreUpdate = ignoreUpdate,
                        onViewportChanged = onViewportChanged,
                        onViewportSettled = onViewportSettled,
                        reorderEnabled = reorderEnabled,
                    )
                }
            }
            if (eink) {
                Box(Modifier.weight(1f)) {
                    einkPageStateHolder.SaveableStateProvider(
                        "library-root:${selectedTab.name}:${state.updateFilter}:${state.sortMode}:${state.sortDescending}:${state.layout}",
                    ) {
                    LibraryPrimaryTabPage(
                        state = state,
                        collections = collections,
                        isEink = true,
                        onImportLocalBooks = onImportLocalBooks,
                        active = true,
                        dragCoordinator = activeDragCoordinator,
                        onOpenCollection = onOpenCollection,
                        onOpenBook = onOpenBook,
                        onOpenMirror = onOpenMirror,
                        onRetry = onRetry,
                        coverState = coverState,
                        onCoverVisibility = onCoverVisibility,
                        onLongPressBook = onLongPressBook,
                        onToggleBookSelection = onToggleBookSelection,
                        onLongPressCollection = onLongPressCollection,
                        onToggleCollectionSelection = onToggleCollectionSelection,
                        onDropBooks = onDropBooks,
                        onDropRejected = onDropRejected,
                        onIgnoreUpdate = ignoreUpdate,
                        onViewportChanged = onViewportChanged,
                        onViewportSettled = onViewportSettled,
                        reorderEnabled = reorderEnabled,
                    )
                }
                }
            } else if (showNavigationNodes && state.isRootProjection) {
                org.tsuyomi.core.ui.components.TsuyomiPullToRefresh(
                    isRefreshing = state.updateSession?.state in setOf(
                        org.tsuyomi.shared.librarydomain.UpdateSessionStates.QUEUED,
                        org.tsuyomi.shared.librarydomain.UpdateSessionStates.RUNNING,
                    ),
                    onRefresh = onRefreshUpdates,
                    modifier = Modifier.weight(1f),
                ) { pagerContent() }
            } else {
                Box(Modifier.weight(1f)) { pagerContent() }
            }
        }
        TsuyomiSnackbarHost(snackbarHostState, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun LibraryRefreshFailure(message: String?, onDismiss: ((String) -> Unit)?) {
    if (message == null) return
    InfoBanner(
        title = message,
        dismissLabel = if (onDismiss != null) stringResource(R.string.updates_dismiss) else null,
        onDismiss = if (onDismiss != null) ({ onDismiss(message) }) else null,
        modifier = Modifier.padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Xs),
    )
}

@Composable
private fun LibraryPrimaryTabPage(
    state: LibraryUiState,
    collections: List<LibraryCollection>,
    currentCollectionId: String? = null,
    isEink: Boolean,
    onImportLocalBooks: (() -> Unit)?,
    active: Boolean,
    dragCoordinator: LibraryDragCoordinator,
    onOpenCollection: (LibraryCollection) -> Unit,
    onOpenBook: (LibraryEntry) -> Unit,
    onOpenMirror: (LibraryMirrorShortcut) -> Unit,
    onRetry: () -> Unit,
    coverState: @Composable (LibraryEntry) -> CoverUiState,
    onCoverVisibility: (LibraryEntry, Boolean) -> Unit,
    onLongPressBook: (BookIdentity) -> Unit,
    onToggleBookSelection: (BookIdentity) -> Unit,
    onLongPressCollection: (String) -> Unit,
    onToggleCollectionSelection: (String) -> Unit,
    onDropBooks: (LibraryDragPayload, LibraryDropDestination) -> Unit,
    onDropRejected: ((String) -> Unit)?,
    onIgnoreUpdate: (org.tsuyomi.shared.librarydomain.UnresolvedUpdate) -> Unit,
    onViewportChanged: (LibraryViewport) -> Unit,
    onViewportSettled: suspend (Int, Int) -> Unit,
    reorderEnabled: Boolean,
) {
    // Keep the pager and its transition alive when the selected tab is fetched on demand.
    // A precomposed neighbour has not yet been read; it is not an authoritative empty list.
    if (state.loading) {
        StateView(TsuyomiStateKind.LOADING, stringResource(R.string.library_loading), modifier = Modifier.fillMaxSize())
        return
    }

    dragCoordinator.onDrop = onDropBooks
    dragCoordinator.onDropRejected = onDropRejected
    val filtered = remember(state.entries, state.filter, state.isRootProjection, state.updateFilter,
        state.updateOnlyEntries, state.updates, state.sortMode, state.sortDescending) {
        state.projectedEntries()
    }
    val rootItems = remember(filtered, collections, currentCollectionId, state.isRootProjection,
        state.collectionCounts, state.mirrorShortcuts, state.rootNodePlacements, state.sortMode) {
        when {
            state.isRootProjection -> buildLibraryRootItems(
                entries = filtered,
                collections = collections.filter { it.parentCollectionId == null },
                collectionCounts = state.collectionCounts,
                mirrors = state.mirrorShortcuts.filter { it.targetId == null },
                placements = state.rootNodePlacements,
                customOrder = state.sortMode == LibrarySortMode.CUSTOM,
            )
            currentCollectionId != null -> collections.filter { it.parentCollectionId == currentCollectionId }
                .sortedWith(compareBy<LibraryCollection> { it.displayOrder }.thenBy { it.collectionId })
                .map { LibraryRootItem.Collection(it, state.collectionCounts[it.collectionId]) } +
                filtered.map(LibraryRootItem::Book)
            else -> null
        }
    }
    val viewportScopeKey = when {
        currentCollectionId != null -> "collection:$currentCollectionId:${state.filter}:${state.updateFilter}"
        state.isRootProjection -> "root:${state.filter}:${state.updateFilter}"
        else -> "library:${state.filter}:${state.updateFilter}"
    }

    Box(Modifier.fillMaxSize().testTag("library-primary-page-${state.filter.name}").libraryDragOverlayHost(dragCoordinator)) {
        key(active) {
            LibraryBookSurface(
                entries = filtered,
                state = state,
                onOpenBook = onOpenBook,
                onLongPressBook = onLongPressBook,
                onToggleBookSelection = onToggleBookSelection,
                dragCoordinator = dragCoordinator,
                dragEnabled = active && !isEink,
                reorderEnabled = active && reorderEnabled && !isEink,
                manualReorderEnabled = active && isEink && reorderEnabled,
                coverState = coverState,
                onCoverVisibility = { entry, visible -> if (active) onCoverVisibility(entry, visible) },
                onIgnoreUpdate = onIgnoreUpdate,
                onViewportChanged = { viewport -> if (active && !isEink) onViewportChanged(viewport) },
                onViewportSettled = { index, offset -> if (active && !isEink) onViewportSettled(index, offset) },
                viewportScopeKey = viewportScopeKey,
                rootItems = rootItems,
                onOpenCollection = onOpenCollection,
                onOpenMirror = onOpenMirror,
                onLongPressCollection = onLongPressCollection,
                onToggleCollectionSelection = onToggleCollectionSelection,
                onManualMove = onDropBooks,
                empty = {
                    val showImport = state.isRootProjection && state.filter == SystemLibraryFilter.ALL &&
                        state.updateFilter == LibraryUpdateFilter.ALL && onImportLocalBooks != null
                    val collection = collections.firstOrNull { it.collectionId == currentCollectionId }
                    StateView(
                        kind = TsuyomiStateKind.EMPTY,
                        title = when {
                            state.isRootProjection && state.updateFilter == LibraryUpdateFilter.UPDATES_ONLY -> "没有待处理更新"
                            currentCollectionId != null -> "收藏夹为空"
                            state.filter == SystemLibraryFilter.CONTINUE -> "没有继续阅读的书籍"
                            state.filter == SystemLibraryFilter.READ_LATER -> "稍后再读为空"
                            else -> "书架为空"
                        },
                        message = when {
                            state.isRootProjection && state.updateFilter == LibraryUpdateFilter.UPDATES_ONLY -> "检查发现的新章节会显示在这里。"
                            currentCollectionId != null && collection?.kind == CollectionKind.SMART -> "符合规则的书籍会自动显示在这里，可在菜单中编辑规则。"
                            currentCollectionId != null -> "在书籍详情的收藏菜单中加入此收藏夹，或从书架拖入书籍。"
                            state.filter == SystemLibraryFilter.CONTINUE -> "开始阅读后，未完成的书籍会显示在这里。"
                            state.filter == SystemLibraryFilter.READ_LATER -> "在书籍详情中加入稍后再读。"
                            else -> "从浏览或搜索中加入书籍。"
                        },
                        actionLabel = when {
                            showImport -> stringResource(R.string.library_action_import_local_books)
                            !state.isRootProjection && currentCollectionId == null -> "刷新"
                            else -> null
                        },
                        onAction = when {
                            showImport -> onImportLocalBooks
                            !state.isRootProjection && currentCollectionId == null -> onRetry
                            else -> null
                        },
                    )
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (active && !isEink) {
            val currentCollection = currentCollectionId?.let { id -> collections.firstOrNull { it.collectionId == id } }
            val draggedBooks = (dragCoordinator.activePayload as? LibraryDragPayload.Books)?.identities.orEmpty()
            val hasApplicableLocalRemoval = when {
                currentCollection?.kind == CollectionKind.MANUAL -> draggedBooks.isNotEmpty()
                state.filter == SystemLibraryFilter.READ_LATER -> draggedBooks.isNotEmpty() && draggedBooks.all { id ->
                    state.entries.firstOrNull { it.book.identity == id }?.readLater == true
                }
                else -> draggedBooks.isNotEmpty() && draggedBooks.all { id ->
                    state.entries.firstOrNull { it.book.identity == id }?.localMembership == true
                }
            }
            val (removeIdleLabel, removeActiveLabel) = when {
                currentCollection?.kind == CollectionKind.MANUAL -> "拖到这里移出收藏夹" to "松开以移出收藏夹"
                state.filter == SystemLibraryFilter.READ_LATER -> "拖到这里移出稍后再读" to "松开以移出稍后再读"
                else -> "拖到这里移出书架" to "松开以移出书架"
            }
            LibraryDragVisualOverlay(
                coordinator = dragCoordinator,
                entries = state.entries,
                layout = state.layout,
                coverState = coverState,
                modifier = Modifier.fillMaxSize(),
                showRemoveTarget = hasApplicableLocalRemoval,
                removeIdleLabel = removeIdleLabel,
                removeActiveLabel = removeActiveLabel,
            )
        }
    }
}

internal fun libraryPrimaryPageFor(tab: SystemLibraryFilter): Int =
    SystemLibraryFilter.primaryTabs.indexOf(tab).coerceAtLeast(0)

internal fun libraryPrimaryTabAt(page: Int): SystemLibraryFilter? =
    SystemLibraryFilter.primaryTabs.getOrNull(page)

internal fun libraryPagerUserScrollEnabled(activeBookDrag: Boolean): Boolean = !activeBookDrag

